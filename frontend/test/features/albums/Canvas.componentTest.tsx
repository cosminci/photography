import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@solidjs/testing-library";
import userEvent from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { CoverCanvas, SpreadCanvas, getCoverCredits, type CanvasPhotos } from "../../../src/features/albums/workspace/Canvas";
import { createCaptionEditing } from "../../../src/features/albums/workspace/PhotoCaption";
import { buildPlacementSession } from "./PlacementSessionStub";
import { coverGeometries } from "./CoverGeometry";

afterEach(cleanup);

const text = { id: "text", kind: "text" as const, x: 50, y: 4, width: 40, height: 90 };
const photo = { id: "slot", kind: "photo" as const, x: 2, y: 4, width: 23, height: 42 };
const transform = { x: 0, y: 0, zoom: 1, mirrored: false };
const savedPhoto = {
  id: "photo",
  filename: "Saved.jpg",
  width: 1200,
  height: 800,
  capturedLocal: null,
  caption: "Saved caption",
  thumbnail: { url: "/saved.jpg", width: 600, height: 400 },
};
const spreadPlacement = {
  id: "placement",
  kind: "spread",
  slotId: photo.id,
  photoId: savedPhoto.id,
  captionCorner: "bottom_right",
  transform,
} as const;

function buildEditing(session: CanvasPhotos["session"], options?: Partial<Omit<CanvasPhotos, "session" | "isReadOnly">>): CanvasPhotos {
  return { session, photos: [], choice: undefined, onChoose: vi.fn(), unavailable: undefined, isReadOnly: false, ...options };
}

describe("Canvas", () => {
  it("should render saved chapter content and focus the highlighted photo slot", () => {
    const refs = buildPlacementSession();
    refs.setPlacements([spreadPlacement]);
    const editing = buildEditing(refs.session, { photos: [savedPhoto], highlightedSlot: photo.id });

    render(() => <SpreadCanvas slots={[text, photo]} title="Title" text="Saved text" label="Chapter" gear="Saved gear" editing={editing} />);

    const composition = within(screen.getByRole("group", { name: "Chapter composition" }));
    const chapter = within(composition.getByRole("group", { name: "Chapter text" }));
    expect(chapter.getByText("Title")).toBeVisible();
    expect(chapter.getByText("Saved text")).toBeVisible();
    expect(chapter.getByRole("group", { name: "Chapter gear" })).toHaveTextContent("Saved gear");
    const slot = composition.getByRole("group", { name: "Photo slot 1" });
    expect(slot).toHaveFocus();
    expect(within(slot).getByRole("img", { name: "Saved.jpg" })).toHaveAttribute("src", "/saved.jpg");
    expect(within(slot).getByText("Saved caption")).toHaveAttribute("data-corner", "bottom_right");
  });

  it("should open the chapter description editor from its visible command", async () => {
    const user = userEvent.setup();
    const onEditText = vi.fn();
    const editing = buildEditing(buildPlacementSession().session, { onEditText });
    render(() => <SpreadCanvas slots={[text]} title="Title" text="Saved text" label="Chapter" editing={editing} />);
    const edit = screen.getByRole("button", { name: "Edit chapter description" });

    await user.click(edit);

    expect(edit).toHaveFocus();
    expect(onEditText).toHaveBeenCalledExactlyOnceWith(edit);
  });

  it("should use the bleed box for the photo frame and keep the caption inset", () => {
    const refs = buildPlacementSession();
    refs.setPlacements([spreadPlacement]);
    const editing = buildEditing(refs.session, { photos: [savedPhoto] });
    const bleedPhoto = {
      ...photo,
      presentation: { bleed: ["left"] as const, contentBox: photo, visibleBox: { x: 0, y: 4, width: 25, height: 42 } },
    };

    render(() => <SpreadCanvas slots={[bleedPhoto]} title="Title" text="Saved text" label="Chapter" editing={editing} />);

    const slot = screen.getByRole("group", { name: "Photo slot 1" });
    expect(slot.parentElement).toHaveStyle({
      left: "0%",
      top: "4%",
      width: "25%",
      height: "42%",
      "--caption-left": "8%",
    });
    const image = within(slot).getByRole<HTMLImageElement>("img", { name: "Saved.jpg" });
    expect(Number.parseFloat(image.style.height)).toBeCloseTo(123.46);
  });

  it("should show an empty slot after its acknowledged placement is removed", () => {
    const refs = buildPlacementSession();
    refs.setPlacements([spreadPlacement]);
    const editing = buildEditing(refs.session, { photos: [savedPhoto] });
    render(() => <SpreadCanvas slots={[photo]} title="Title" text="" label="Chapter" editing={editing} />);
    const slot = within(screen.getByRole("group", { name: "Photo slot 1" }));
    expect(slot.getByRole("img", { name: "Saved.jpg" })).toBeVisible();

    refs.setPlacements([]);

    expect(slot.getByRole("button", { name: "Photo slot 1: empty" })).toBeEnabled();
    expect(slot.queryByRole("img")).not.toBeInTheDocument();
  });

  it("should explain why a caption cannot be edited after losing ownership", () => {
    const refs = buildPlacementSession();
    refs.setPlacements([spreadPlacement]);
    const reason = "This editor no longer owns the chapter.";

    render(() => {
      const editing = buildEditing(refs.session, {
        photos: [savedPhoto],
        ownershipUnavailable: reason,
        captions: createCaptionEditing({ save: vi.fn(), read: vi.fn(), onBlock: vi.fn() }),
      });
      return <SpreadCanvas slots={[photo]} title="Title" text="" label="Chapter" editing={editing} />;
    });

    const slot = within(screen.getByRole("group", { name: "Photo slot 1" }));
    const caption = slot.getByRole("button", { name: "Edit caption for Saved.jpg" });
    expect(caption).toHaveAttribute("aria-disabled", "true");
    expect(caption).toHaveAccessibleDescription(reason);
  });

  it("should render synopsis artwork, report failed flags and restore changed country artwork", () => {
    const refs = buildPlacementSession();
    const [countries, setCountries] = createSignal<readonly { id: string; name: string; code: string }[]>([{ id: "jp", name: "Japan", code: "JP" }]);
    const editing = buildEditing(refs.session, { onEditText: vi.fn(), textUnavailable: "Read content" });
    render(() => <SpreadCanvas slots={[text]} title="Title" text="Synopsis" label="Synopsis" synopsisCountries={countries()} editing={editing} />);

    expect(screen.getByRole("img", { name: "Japan flag" })).toHaveAttribute("href", "/flags/jp.png");
    const synopsis = screen.getByRole("group", { name: "Synopsis text" });
    expect(synopsis).toHaveTextContent("Synopsis");
    expect(synopsis).toHaveStyle({ width: "50%" });
    expect(screen.getByRole("button", { name: "Edit synopsis" })).toBeDisabled();
    fireEvent.error(screen.getByRole("img", { name: "Japan flag" }));
    expect(screen.getByRole("alert")).toHaveTextContent("Flag artwork is unavailable for Japan.");
    setCountries([]);
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByRole("group", { name: "Synopsis country flags" })).not.toBeInTheDocument();
    setCountries([{ id: "ro", name: "Romania", code: "RO" }]);
    expect(screen.getByRole("img", { name: "Romania flag" })).toBeInTheDocument();
  });

  it("should present read-only geometry without exposing editing commands", () => {
    render(() => <SpreadCanvas slots={[text, photo]} title="Title" text="Text" label="Synopsis" />);

    expect(screen.getByRole("img", { name: "Synopsis composition" })).toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  it("should render acknowledged cover geometry and update the visible spine owner", () => {
    const refs = buildPlacementSession();
    const frontPhoto = { ...savedPhoto, id: "front-photo", filename: "Front.jpg", thumbnail: { ...savedPhoto.thumbnail, url: "/front.jpg" } };
    refs.setPlacements([
      { kind: "cover", id: "back-placement", slotId: "back", photoId: savedPhoto.id, transform },
      { kind: "cover", id: "front-placement", slotId: "front", photoId: frontPhoto.id, transform },
    ]);
    const [reader, setReader] = createSignal(false);
    const editing: CanvasPhotos = {
      ...buildEditing(refs.session, { photos: [savedPhoto, frontPhoto] }),
      get isReadOnly() {
        return reader();
      },
    };
    render(() => <CoverCanvas title="Title" year={2026} authors={["Mara", "Cosmin"]} editing={editing} />);
    expect(screen.getByRole("group", { name: /Cover: back/ })).toHaveAttribute("aria-busy", "true");
    refs.setSnapshot({
      kind: "cover",
      placements: [],
      frontSlotId: "front",
      backSlotId: "back",
      spineOwner: "front",
      pageCount: 30,
      geometry: coverGeometries.front,
    });

    const cover = within(screen.getByRole("group", { name: /Cover: back/ }));
    expect(cover.getByText("by Cosmin & Mara · 2026")).toBeVisible();
    const back = cover.getByRole("group", { name: "Back cover" });
    const front = cover.getByRole("group", { name: "Front cover" });
    expect(back.parentElement).toHaveStyle({ left: "0%", width: "49%" });
    expect(front.parentElement).toHaveStyle({ left: "49%", width: "51%" });
    expect(within(back).getByRole("img", { name: "Saved.jpg" })).toHaveAttribute("src", "/saved.jpg");
    expect(within(front).getByRole("img", { name: "Front.jpg" })).toHaveAttribute("src", "/front.jpg");
    expect(cover.getByRole("img", { name: "Spine: front cover" })).toHaveStyle({ left: "49%", width: "2%" });
    refs.setSnapshot({
      kind: "cover",
      placements: [],
      frontSlotId: "front",
      backSlotId: "back",
      spineOwner: "back",
      pageCount: 30,
      geometry: coverGeometries.back,
    });
    expect(cover.getByRole("img", { name: "Spine: back cover" })).toBeVisible();
    expect(cover.getByRole("group", { name: "Front cover" }).parentElement).toHaveStyle({ left: "51%", width: "49%" });
    expect(cover.getByText("Spine/gutter: back cover")).toBeVisible();
    setReader(true);
    expect(screen.getByRole("img", { name: /Cover: back/ })).toHaveAttribute("aria-busy", "false");
    refs.setSnapshot({
      kind: "spread",
      id: "spread",
      placements: [],
      layout: { kind: "photos_only", templateId: "layout", slots: [], bleed: { state: "disabled", available: true } },
    });
    expect(screen.getByRole("img", { name: /Cover: back/ })).toHaveAttribute("aria-busy", "true");
  });

  it.each([
    ["Back cover", "back"],
    ["Front cover", "front"],
  ] as const)("should place a chosen photo on the acknowledged %s slot", async (label, slotId) => {
    const user = userEvent.setup();
    const refs = buildPlacementSession();
    refs.setSnapshot({
      kind: "cover",
      placements: [],
      frontSlotId: "front",
      backSlotId: "back",
      spineOwner: "front",
      pageCount: 30,
      geometry: coverGeometries.front,
    });
    const onChoose = vi.fn();
    const editing = buildEditing(refs.session, {
      photos: [savedPhoto],
      choice: { kind: "photo", photoId: savedPhoto.id },
      onChoose,
    });
    render(() => <CoverCanvas title="Title" year={2026} authors={["Mara"]} editing={editing} />);
    const cover = within(screen.getByRole("group", { name: /Cover: back/ }));
    const target = within(cover.getByRole("group", { name: label })).getByRole("button", { name: `${label}: empty` });

    await user.click(target);

    expect(refs.session.edit).toHaveBeenCalledExactlyOnceWith({ operation: "place", photoId: savedPhoto.id, slotId });
    expect(onChoose).toHaveBeenCalledExactlyOnceWith(undefined);
  });

  it("should reject unavailable attribution and preserve display order independently of selection order", () => {
    expect(() => getCoverCredits([])).toThrow("Cover attribution requires an author");
    expect(getCoverCredits(["Iacob", "Cosmin", "Mara"])).toBe("by Cosmin, Mara & Iacob");
  });

  it.each([
    [["Cosmin"], "by Cosmin"],
    [["Mara"], "by Mara"],
    [["Iacob"], "by Iacob"],
    [["Cosmin", "Mara"], "by Cosmin & Mara"],
    [["Cosmin", "Iacob"], "by Cosmin & Iacob"],
    [["Mara", "Iacob"], "by Mara & Iacob"],
    [["Cosmin", "Mara", "Iacob"], "by Cosmin, Mara & Iacob"],
  ] as const)("should credit the selected authors %j", (authors, expected) => {
    expect(getCoverCredits(authors)).toBe(expected);
  });
});
