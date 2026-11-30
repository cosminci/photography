import { coverGeometries } from "./CoverGeometry";
import { fireEvent, render, screen, waitFor } from "@solidjs/testing-library";
import { userEvent } from "@testing-library/user-event";
import { createSignal } from "solid-js";
import { afterAll, beforeAll, describe, expect, it, vi } from "vitest";
import { ChapterOutline, SpreadThumbnail } from "../../../src/features/albums/workspace/ChapterOutline";
import { AlbumCoverPreview } from "../../../src/features/albums/dashboard/AlbumCoverPreview";
import type { Photo } from "../../../src/features/albums/model/Photo";
import type { CoverSnapshot, SpreadPlacement } from "../../../src/features/albums/model/Placement";
import type { Spread } from "../../../src/features/albums/model/Workspace";
import { SavedPhoto } from "../../../src/features/albums/workspace/SavedPhoto";

const photo: Photo = {
  id: "photo",
  filename: "Mountains.jpg",
  capturedLocal: null,
  width: 4000,
  height: 2000,
  caption: null,
  thumbnail: { url: "/thumbnail.jpg", width: 400, height: 200 },
};
const placement: SpreadPlacement = {
  kind: "spread",
  id: "placement",
  slotId: "slot",
  photoId: photo.id,
  transform: { x: 10, y: -5, zoom: 2, mirrored: true },
  captionCorner: "bottom_right",
};
const cover: CoverSnapshot = {
  kind: "cover",
  pageCount: 24,
  frontSlotId: "front",
  backSlotId: "back",
  geometry: coverGeometries.front,
  spineOwner: "front",
  placements: [{ ...placement, kind: "cover", slotId: "front" }],
};
const album = { id: "album", year: 2026, title: "Journey", createdAt: "2026-01-01T00:00:00Z" };

describe("saved composition previews", () => {
  beforeAll(() => {
    vi.stubGlobal(
      "ResizeObserver",
      class {
        observe = vi.fn();
        disconnect = vi.fn();
      },
    );
  });
  afterAll(() => {
    vi.unstubAllGlobals();
  });

  it("should render acknowledged navigator photographs and transforms without acquiring data", () => {
    renderThumbnail();

    const image = screen.getByAltText(photo.filename);
    expect(image).toHaveAttribute("src", photo.thumbnail.url);
    expect(image).toHaveStyle({ transform: "scaleX(-1)" });
  });

  it("should update acknowledged transforms in place", () => {
    const setSaved = renderThumbnail();
    const image = screen.getByAltText(photo.filename);
    const width = image.style.width;

    setSaved([{ ...placement, transform: { ...placement.transform, zoom: 3, mirrored: false } }]);

    expect(screen.getByAltText(photo.filename)).toBe(image);
    expect(image.style.width).not.toBe(width);
    expect(image.style.transform).toBe("");
  });

  it("should report a saved cover that cannot be read", async () => {
    renderRecoveringCover();

    expect(await screen.findByRole("alert")).toHaveTextContent("Cover preview could not be loaded");
  });

  it("should reread the saved cover and its referenced photo on retry", async () => {
    const user = userEvent.setup();
    const client = renderRecoveringCover();
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Retry cover preview" }));

    const image = await screen.findByAltText(photo.filename);
    expect(client.readPhoto).toHaveBeenCalledExactlyOnceWith(photo.id);
    expect(image).toHaveStyle({ transform: "scaleX(-1)" });
  });

  it("should report a front-cover photograph that fails to load", async () => {
    const user = userEvent.setup();
    const { image } = await renderLoadedCover(user);

    fireEvent.error(image);

    expect(screen.getByRole("alert")).toHaveTextContent("Front cover photograph could not be loaded");
  });

  it("should retry front-cover media without rereading saved data", async () => {
    const user = userEvent.setup();
    const { client, image } = await renderLoadedCover(user);
    fireEvent.error(image);

    await user.click(screen.getByRole("button", { name: "Retry front-cover photograph" }));

    await waitFor(() => {
      expect(image.getAttribute("src")).toContain("retry=1");
    });
    expect(client.readPlacements).toHaveBeenCalledTimes(2);
    expect(client.readPhoto).toHaveBeenCalledTimes(1);
  });

  const back = { ...photo, id: "back-photo", filename: "Forest.jpg" };

  it.each(["front", "back"] as const)("should show both faces with %s-owned spine framing", async (owner) => {
    const { client, frontImage, backImage } = await renderBothFaces(owner);

    const frame = coverGeometries[owner].front;
    expect(screen.queryByText("Front cover")).not.toBeInTheDocument();
    expect(screen.queryByText("Back cover")).not.toBeInTheDocument();
    expect(screen.getByText("(24 pages)")).toBeInTheDocument();
    expect(frontImage).toHaveStyle({ transform: "scaleX(-1)" });
    expect(screen.getByRole("img", { name: `Spine: ${owner} cover` })).toBeInTheDocument();
    expect(Number.parseFloat(frontImage.style.width)).toBeCloseTo((2880 / frame.width) * 100);
    expect(Number.parseFloat(frontImage.style.height)).toBeCloseTo(200);
    expect(Number.parseFloat(frontImage.style.left)).toBeCloseTo((((frame.width - 2880) / 2 - 10) / frame.width) * 100);
    expect(Number.parseFloat(frontImage.style.top)).toBeCloseTo((-365 / 720) * 100);
    expect(backImage.style.transform).toBe("");
    expect(client.readPhoto).toHaveBeenCalledTimes(2);
  });

  it.each(["front", "back"] as const)("should recover back-cover media independently with %s-owned spine", async (owner) => {
    const user = userEvent.setup();
    const { client, frontImage, backImage } = await renderBothFaces(owner);
    fireEvent.error(backImage);

    await user.click(screen.getByRole("button", { name: "Retry back-cover photograph" }));

    await waitFor(() => {
      expect(backImage.getAttribute("src")).toContain("retry=1");
    });
    expect(frontImage.getAttribute("src")).not.toContain("retry=");
    expect(client.readPlacements).toHaveBeenCalledTimes(1);
  });

  it("should read a photograph shared by both cover faces once", async () => {
    const client = {
      readPlacements: vi.fn().mockResolvedValue({ ...cover, placements: [...cover.placements, { ...placement, kind: "cover", slotId: "back" }] }),
      readPhoto: vi.fn().mockResolvedValue(photo),
    };

    render(() => <AlbumCoverPreview album={album} client={client} />);

    await waitFor(() => {
      expect(screen.getAllByAltText(photo.filename)).toHaveLength(2);
    });
    expect(client.readPhoto).toHaveBeenCalledExactlyOnceWith(photo.id);
  });

  it("should show an empty front cover without requesting an unrelated photo", async () => {
    const client = { readPlacements: vi.fn().mockResolvedValue({ ...cover, placements: [] }), readPhoto: vi.fn() };

    render(() => <AlbumCoverPreview album={album} client={client} />);

    expect(await screen.findByText("No front-cover photograph")).toBeVisible();
    expect(screen.getByText("No back-cover photograph")).toBeVisible();
    expect(client.readPhoto).not.toHaveBeenCalled();
  });

  it("should show a silent loading status while the saved cover is read", () => {
    const client = { readPlacements: vi.fn().mockReturnValue(new Promise(() => undefined)), readPhoto: vi.fn() };

    render(() => <AlbumCoverPreview album={album} client={client} />);

    expect(screen.getByRole("status", { name: "Loading cover preview" })).toBeEmptyDOMElement();
    expect(screen.queryByText("Loading cover preview…")).not.toBeInTheDocument();
  });

  const photoFailures = [
    { name: "missing referenced photograph", readPhoto: () => Promise.reject(new Error("Photo missing")) },
    { name: "foreign photograph identity", readPhoto: () => Promise.resolve({ ...photo, id: "foreign" }) },
  ];

  it.each(photoFailures)("should expose $name as a data failure rather than an empty cover", async ({ readPhoto }) => {
    renderPhotoFailure(readPhoto);

    expect(await screen.findByRole("alert")).toHaveTextContent("Cover preview could not be loaded");
    expect(screen.queryByText("No front-cover photograph")).not.toBeInTheDocument();
  });

  it.each(photoFailures)("should retry $name as a data failure", async ({ readPhoto }) => {
    const user = userEvent.setup();
    renderPhotoFailure(readPhoto);
    await screen.findByRole("alert");

    await user.click(screen.getByRole("button", { name: "Retry cover preview" }));

    expect(await screen.findByAltText(photo.filename)).toHaveAttribute("src", photo.thumbnail.url);
  });

  it("should retry shared media URLs with an existing query without rereading saved composition", () => {
    const { onImage, image } = renderSavedPhoto();

    expect(image).toHaveAttribute("src", "/thumbnail.jpg?v=2&retry=2");
    expect(onImage).toHaveBeenCalledWith(image);
  });

  it("should report shared media load failures", () => {
    const { onError, image } = renderSavedPhoto();

    fireEvent.error(image);

    expect(onError).toHaveBeenCalledExactlyOnceWith();
  });

  const slot = { id: "slot", kind: "photo" as const, x: 0, y: 0, width: 50, height: 100 };
  const start: Spread = {
    id: "start",
    kind: "album_start",
    chapter: null,
    templateId: "template",
    slots: [slot],
    placements: [placement],
    bleed: { state: "disabled", available: true },
  };
  const opening: Spread = {
    ...start,
    id: "chapter-start",
    kind: "chapter_start",
    chapter: "chapter",
    slots: [{ ...slot, id: "opening-slot" }],
    placements: [],
  };
  const secondPlacement = { ...placement, id: "second-placement", slotId: "second-slot", photoId: "missing" };
  const second: Spread = {
    ...start,
    id: "second",
    kind: "photos_only",
    chapter: "chapter",
    slots: [{ ...slot, id: "second-slot" }],
    placements: [secondPlacement],
  };

  it("should report unavailable navigator photo data", () => {
    renderNavigator();

    expect(screen.getByRole("alert")).toHaveTextContent("Saved navigator photo data is unavailable");
  });

  it("should reload navigator data on request", async () => {
    const user = userEvent.setup();
    const { retry } = renderNavigator();

    await user.click(screen.getByRole("button", { name: "Reload navigator data" }));

    expect(retry).toHaveBeenCalledExactlyOnceWith();
    expect(screen.queryByRole("alert")).not.toBeInTheDocument();
  });

  it("should report navigator photographs that fail to load", async () => {
    const user = userEvent.setup();
    await renderRecoveredNavigator(user);

    fireEvent.error(screen.getByAltText(photo.filename));
    fireEvent.error(screen.getByAltText("Recovered.jpg"));

    expect(screen.getByRole("alert")).toHaveTextContent("Some navigator photographs could not be loaded");
  });

  it("should retry navigator photographs on request", async () => {
    const user = userEvent.setup();
    await renderRecoveredNavigator(user);
    fireEvent.error(screen.getByAltText(photo.filename));

    await user.click(screen.getByRole("button", { name: "Retry navigator photographs" }));

    expect(screen.getByAltText(photo.filename)).toHaveAttribute("src", "/thumbnail.jpg?retry=1");
  });

  it("should preserve selected links and scroll on acknowledged preview updates", async () => {
    const user = userEvent.setup();
    const { select, setSpreads } = await renderRecoveredNavigator(user);
    const current = screen.getByRole("link", { name: "Mountains · Photo spread 1" });
    const strip = screen.getByRole("navigation", { name: "Album organization" });
    await waitFor(() => expect(current).toHaveAttribute("aria-current", "page"));
    strip.scrollLeft = 42;

    setSpreads([start, opening, { ...second, placements: [{ ...secondPlacement, transform: { ...placement.transform, zoom: 3 } }] }]);

    expect(screen.getByRole("link", { name: "Mountains · Photo spread 1" })).toBe(current);
    expect(current).toHaveAttribute("aria-current", "page");
    expect(strip.scrollLeft).toBe(42);
    expect(select).not.toHaveBeenCalled();
  });

  function renderThumbnail() {
    const [saved, setSaved] = createSignal<readonly SpreadPlacement[]>([placement]);
    render(() => (
      <SpreadThumbnail slots={[{ id: "slot", kind: "photo", x: 0, y: 0, width: 50, height: 100 }]} placements={saved()} photos={[photo]} />
    ));
    return setSaved;
  }

  function renderRecoveringCover() {
    const client = {
      readPlacements: vi.fn().mockRejectedValueOnce(new Error("unavailable")).mockResolvedValue(cover),
      readPhoto: vi.fn().mockResolvedValue(photo),
    };
    render(() => <AlbumCoverPreview album={album} client={client} />);
    return client;
  }

  async function renderLoadedCover(user: ReturnType<typeof userEvent.setup>) {
    const client = renderRecoveringCover();
    await user.click(await screen.findByRole("button", { name: "Retry cover preview" }));
    return { client, image: await screen.findByAltText(photo.filename) };
  }

  async function renderBothFaces(owner: "front" | "back") {
    const client = {
      readPlacements: vi.fn().mockResolvedValue({
        ...cover,
        spineOwner: owner,
        geometry: coverGeometries[owner],
        placements: [
          ...cover.placements,
          {
            ...placement,
            kind: "cover",
            id: "back-placement",
            slotId: "back",
            photoId: back.id,
            transform: { x: 0, y: 0, zoom: 1, mirrored: false },
          },
        ],
      }),
      readPhoto: vi.fn().mockImplementation((id: string) => Promise.resolve(id === photo.id ? photo : back)),
    };
    render(() => <AlbumCoverPreview album={album} client={client} />);
    return { client, frontImage: await screen.findByAltText(photo.filename), backImage: await screen.findByAltText(back.filename) };
  }

  function renderPhotoFailure(readPhoto: () => Promise<Photo>) {
    const client = {
      readPlacements: vi.fn().mockResolvedValue(cover),
      readPhoto: vi.fn().mockImplementationOnce(readPhoto).mockResolvedValue(photo),
    };
    render(() => <AlbumCoverPreview album={album} client={client} />);
  }

  function renderSavedPhoto() {
    const onError = vi.fn();
    const onImage = vi.fn();
    render(() => (
      <SavedPhoto
        photo={{ ...photo, thumbnail: { ...photo.thumbnail, url: "/thumbnail.jpg?v=2" } }}
        transform={placement.transform}
        width={100}
        height={100}
        retry={2}
        onError={onError}
        onImage={onImage}
      />
    ));
    return { onError, onImage, image: screen.getByAltText(photo.filename) };
  }

  function renderNavigator() {
    const [photos, setPhotos] = createSignal<readonly Photo[]>([photo]);
    const [spreads, setSpreads] = createSignal<readonly Spread[]>([start, opening, second]);
    const retry = vi.fn(() => setPhotos([photo, { ...photo, id: "missing", filename: "Recovered.jpg" }]));
    const select = vi.fn();
    render(() => (
      <ChapterOutline
        albumId="album"
        chapters={[{ id: "chapter", name: "Mountains" }]}
        spreads={spreads()}
        photos={photos()}
        onRetry={retry}
        part="second"
        creationReason={undefined}
        unavailable={undefined}
        onAdd={vi.fn()}
        onMove={vi.fn()}
        onDelete={vi.fn()}
        onSelect={select}
        onCreate={vi.fn()}
      />
    ));
    return { retry, select, setSpreads };
  }

  async function renderRecoveredNavigator(user: ReturnType<typeof userEvent.setup>) {
    const navigator = renderNavigator();
    await user.click(screen.getByRole("button", { name: "Reload navigator data" }));
    return navigator;
  }
});
