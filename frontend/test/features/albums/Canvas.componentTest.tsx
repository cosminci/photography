import { afterEach, describe, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, within } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { CoverCanvas, SpreadCanvas, getCoverCredits, type CanvasPhotos } from "../../../src/features/albums/workspace/Canvas";
import { createCaptionEditing } from "../../../src/features/albums/workspace/PhotoCaption";
import type { Slot } from "../../../src/features/albums/model/Workspace";
import { buildPlacementSession } from "./PlacementSessionStub";
import { coverGeometries } from "./CoverGeometry";

afterEach(cleanup);

const text = { id: "text", kind: "text" as const, x: 50, y: 4, width: 40, height: 90 };
const photo = { id: "slot", kind: "photo" as const, x: 2, y: 4, width: 23, height: 42 };

describe("Canvas", () => {
  const savedPhoto = {
    id: "photo",
    filename: "Saved.jpg",
    width: 1200,
    height: 800,
    capturedLocal: null,
    caption: null,
    thumbnail: { url: "/saved.jpg", width: 600, height: 400 },
  };
  const placement = {
    id: "placement",
    kind: "spread" as const,
    slotId: photo.id,
    photoId: savedPhoto.id,
    captionCorner: "bottom_right" as const,
    transform: { x: 0, y: 0, zoom: 1, mirrored: false },
  };
  const coverPlacements = [
    { id: "back-placement", kind: "cover" as const, slotId: "back", photoId: savedPhoto.id, transform: placement.transform },
    { id: "front-placement", kind: "cover" as const, slotId: "front", photoId: savedPhoto.id, transform: placement.transform },
  ];

  it("should present the chapter text, gear and placed photo in the highlighted slot", () => {
    renderEditableSpread();

    expect({
      text: screen.getByRole("group", { name: "Chapter text" }).textContent,
      gear: screen.getByRole("group", { name: "Chapter gear" }).textContent,
      photo: screen.getByRole("img", { name: "Saved.jpg" }).getAttribute("src"),
      highlighted: screen.getByRole("group", { name: "Photo slot 1" }).getAttribute("aria-current"),
    }).toEqual({ text: "TitleSaved textSaved gear", gear: "Saved gear", photo: "/saved.jpg", highlighted: "true" });
  });

  it("should place the chosen photo when its slot is activated", async () => {
    const user = userEvent.setup();
    const { refs, editing } = renderEditableSpread();

    await user.click(screen.getByRole("button", { name: "Photo slot 1: Saved.jpg" }));

    expect({ edits: refs.session.edit.mock.calls, choices: vi.mocked(editing.onChoose).mock.calls }).toEqual({
      edits: [[{ operation: "place", photoId: savedPhoto.id, slotId: photo.id }]],
      choices: [[undefined]],
    });
  });

  it("should request description editing from the text slot", async () => {
    const user = userEvent.setup();
    const { editing } = renderEditableSpread();
    const edit = screen.getByRole("button", { name: "Edit chapter description" });

    await user.click(edit);

    expect(editing.onEditText).toHaveBeenCalledExactlyOnceWith(edit);
  });

  it("should crop a bled photo slot from its visible box", () => {
    const { setSlots } = renderEditableSpread();

    setSlots([text, { ...photo, presentation: { bleed: ["left"], contentBox: photo, visibleBox: { x: 0, y: 4, width: 25, height: 42 } } }]);

    expect(screen.getByRole("img", { name: "Saved.jpg" })).toHaveStyle({ width: "100%", height: "123.45682468919557%" });
  });

  it("should release the placed photo when its placement is removed", () => {
    const { refs } = renderEditableSpread();

    refs.setPlacements([]);

    expect(screen.getByRole("button", { name: "Photo slot 1: empty" })).toBeEmptyDOMElement();
  });

  it("should remove the description command when the text slot disappears", () => {
    const { setSlots } = renderEditableSpread();

    setSlots([]);

    expect(screen.queryByRole("button", { name: "Edit chapter description" })).not.toBeInTheDocument();
  });

  it("should explain why lost ownership disables the caption command", () => {
    const refs = buildPlacementSession();
    refs.setPlacements([placement]);

    render(() => {
      const captions = createCaptionEditing({ save: vi.fn(), read: vi.fn(), onBlock: vi.fn() });
      const editing: CanvasPhotos = {
        session: refs.session,
        photos: [savedPhoto],
        choice: undefined,
        onChoose: vi.fn(),
        unavailable: undefined,
        ownershipUnavailable: "Another editor owns the album.",
        readerOpen: false,
        captions,
      };
      return <SpreadCanvas slots={[photo]} title="Title" text="" label="Chapter" editing={editing} />;
    });

    const caption = screen.getByRole("button", { name: "Add caption for Saved.jpg" });
    expect(caption).toHaveAttribute("aria-disabled", "true");
    expect(caption).toHaveAccessibleDescription("Another editor owns the album.");
  });

  it("should render synopsis flag artwork beside a narrowed text block with editing unavailable", () => {
    renderSynopsis();

    expect(screen.getByRole("img", { name: "Japan flag" })).toHaveAttribute("href", "/flags/jp.png");
    expect(screen.getByRole("group", { name: "Synopsis text" })).toHaveStyle({ width: "50%" });
    expect(screen.getByRole("button", { name: "Edit synopsis" })).toBeDisabled();
  });

  it("should report flag artwork that fails to load", () => {
    renderSynopsis();

    fireEvent.error(screen.getByRole("img", { name: "Japan flag" }));

    expect(screen.getByRole("alert")).toHaveTextContent("Flag artwork is unavailable for Japan.");
  });

  it("should clear failed flag reports and the flag group when countries are removed", () => {
    const setCountries = renderSynopsis();
    fireEvent.error(screen.getByRole("img", { name: "Japan flag" }));

    setCountries([]);

    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
    expect(screen.queryByRole("group", { name: "Synopsis country flags" })).not.toBeInTheDocument();
  });

  it("should restore flag artwork for changed countries", () => {
    const setCountries = renderSynopsis();
    setCountries([]);

    setCountries([{ id: "ro", name: "Romania", code: "RO" }]);

    expect(screen.getByRole("img", { name: "Romania flag" })).toBeInTheDocument();
  });

  it("should present read-only geometry without exposing editing commands", () => {
    render(() => <SpreadCanvas slots={[text, photo]} title="Title" text="Text" label="Synopsis" />);

    expect(screen.getByRole("img", { name: "Synopsis composition" })).toBeInTheDocument();
    expect(screen.queryByRole("button")).not.toBeInTheDocument();
  });

  it("should mark the cover busy until its sides are acknowledged", () => {
    renderCover();

    expect(screen.getByRole("group", { name: /Cover: back/ })).toHaveAttribute("aria-busy", "true");
  });

  it("should present acknowledged cover sides, credits and front spine ownership", () => {
    const { refs } = renderCover();

    refs.setSnapshot(buildCoverSnapshot("front"));

    expect({
      sides: screen.getAllByRole("button", { name: /cover: empty$/ }).map((side) => side.getAttribute("aria-label")),
      credits: screen.getByText("by Cosmin & Mara · 2026").tagName,
      spine: screen.getByRole("img", { name: "Spine: front cover" }).tagName,
    }).toEqual({ sides: ["Back cover: empty", "Front cover: empty"], credits: "P", spine: "DIV" });
  });

  it("should crop each cover side photo from the acknowledged geometry", () => {
    const { refs } = renderCover();
    refs.setPlacements(coverPlacements);

    refs.setSnapshot(buildCoverSnapshot("front"));

    expect({
      back: within(screen.getByRole("group", { name: "Back cover" })).getByRole("img", { name: "Saved.jpg" }).style.height,
      front: within(screen.getByRole("group", { name: "Front cover" })).getByRole("img", { name: "Saved.jpg" }).style.height,
    }).toEqual({ back: "108.88888888888889%", front: "113.33333333333333%" });
  });

  it("should label back spine ownership", () => {
    const { refs } = renderCover();

    refs.setSnapshot(buildCoverSnapshot("back"));

    expect(screen.getByText("Spine/gutter: back cover")).toBeInTheDocument();
  });

  it("should present an acknowledged cover as an idle image in reader mode", () => {
    const { refs, setReaderOpen } = renderCover();
    refs.setSnapshot(buildCoverSnapshot("back"));

    setReaderOpen(true);

    expect(screen.getByRole("img", { name: /Cover: back/ })).toHaveAttribute("aria-busy", "false");
  });

  it("should mark the cover busy again when the session moves to a spread", () => {
    const { refs, setReaderOpen } = renderCover();
    refs.setSnapshot(buildCoverSnapshot("back"));
    setReaderOpen(true);

    refs.setSnapshot({
      kind: "spread",
      id: "spread",
      placements: [],
      layout: { kind: "photos_only", templateId: "layout", slots: [], bleed: { state: "disabled", available: true } },
    });

    expect(screen.getByRole("img", { name: /Cover: back/ })).toHaveAttribute("aria-busy", "true");
  });

  it("should reject unavailable attribution", () => {
    expect(() => getCoverCredits([])).toThrow("Cover attribution requires an author");
  });

  it.each([
    [["Cosmin"], "by Cosmin"],
    [["Mara"], "by Mara"],
    [["Iacob"], "by Iacob"],
    [["Cosmin", "Mara"], "by Cosmin & Mara"],
    [["Cosmin", "Iacob"], "by Cosmin & Iacob"],
    [["Mara", "Iacob"], "by Mara & Iacob"],
    [["Cosmin", "Mara", "Iacob"], "by Cosmin, Mara & Iacob"],
    [["Iacob", "Cosmin", "Mara"], "by Cosmin, Mara & Iacob"],
  ] as const)("should credit the selected authors %j", (authors, expected) => {
    expect(getCoverCredits(authors)).toBe(expected);
  });

  function renderEditableSpread() {
    const refs = buildPlacementSession();
    refs.setPlacements([placement]);
    const [slots, setSlots] = createSignal<readonly Slot[]>([text, photo]);
    const editing: CanvasPhotos = {
      session: refs.session,
      photos: [savedPhoto],
      choice: { kind: "photo", photoId: savedPhoto.id },
      onChoose: vi.fn(),
      onEditText: vi.fn(),
      unavailable: undefined,
      readerOpen: false,
      highlightedSlot: photo.id,
    };
    render(() => <SpreadCanvas slots={slots()} title="Title" text="Saved text" label="Chapter" gear="Saved gear" editing={editing} />);
    return { refs, setSlots, editing };
  }

  function renderSynopsis() {
    const [countries, setCountries] = createSignal<readonly { id: string; name: string; code: string }[]>([{ id: "jp", name: "Japan", code: "JP" }]);
    const editing: CanvasPhotos = {
      session: buildPlacementSession().session,
      photos: [],
      choice: undefined,
      onChoose: vi.fn(),
      onEditText: vi.fn(),
      unavailable: undefined,
      textUnavailable: "Read content",
      readerOpen: false,
    };
    render(() => <SpreadCanvas slots={[text]} title="Title" text="Synopsis" label="Synopsis" synopsisCountries={countries()} editing={editing} />);
    return setCountries;
  }

  function renderCover() {
    const refs = buildPlacementSession();
    const [readerOpen, setReaderOpen] = createSignal(false);
    const editing: CanvasPhotos = {
      session: refs.session,
      photos: [savedPhoto],
      choice: undefined,
      onChoose: vi.fn(),
      unavailable: undefined,
      get readerOpen() {
        return readerOpen();
      },
    };
    render(() => <CoverCanvas title="Title" year={2026} authors={["Mara", "Cosmin"]} editing={editing} />);
    return { refs, setReaderOpen };
  }

  function buildCoverSnapshot(spineOwner: "front" | "back") {
    return {
      kind: "cover" as const,
      placements: [],
      frontSlotId: "front",
      backSlotId: "back",
      spineOwner,
      pageCount: 30,
      geometry: coverGeometries[spineOwner],
    };
  }
});
